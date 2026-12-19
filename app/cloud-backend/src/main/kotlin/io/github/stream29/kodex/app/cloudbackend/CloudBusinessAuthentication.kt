package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.withContext
import kotlin.time.Instant

internal const val BusinessCsrfHeader = BusinessProtocolHeader

internal enum class BusinessCaller { OperatorBearer, OperatorCookie, AgentCli, EnvironmentAgent, Unauthenticated }

/** The authenticated identity; only [Cli] variants may reach the server CLI. */
internal sealed interface CallerIdentity {
    sealed interface Cli : CallerIdentity {
        val credential: BusinessCredential
    }

    data class OperatorBearer(override val credential: BusinessCredential) : Cli
    data class AgentCli(val host: AgentCliHostKey, override val credential: BusinessCredential) : Cli
    data class OperatorCookie(val credential: BusinessCredential) : CallerIdentity
    data object EnvironmentAgent : CallerIdentity
}

/** A Cloud upstream request is never classified by a desktop page's loopback cookie. */
internal class CloudBusinessAuthentication(
    private val protocolVersion: String,
    private val config: CloudBackendServerConfig,
    private val proxies: TrustedProxyAllowlist,
    private val agentCli: AgentCliCredentialRegistry,
    private val resolvePrincipal: suspend (RoutingCall) -> AuthenticatedPrincipal?,
    private val isBrowserActive: suspend (String) -> Boolean,
    private val isTokenActive: suspend (String) -> Boolean,
    private val isLiveHost: suspend (AgentCliHostKey) -> Boolean,
) : BusinessAuthenticator {
    constructor(
        protocolVersion: String,
        config: CloudBackendServerConfig,
        proxies: TrustedProxyAllowlist,
        database: PostgresDatabase,
        tokens: PostgresDeviceTokenStore,
        agentCli: AgentCliCredentialRegistry,
        activeHub: EnvironmentConnectionHub,
        turnStore: TurnStore?,
        acpBridges: AcpBridgeRegistry?,
        terminalStore: EnvironmentTerminalStore,
    ) : this(
        protocolVersion, config, proxies, database, tokens, agentCli,
        AgentCliHostLiveness(database, activeHub, turnStore, acpBridges, terminalStore)::isLiveHost,
    )

    constructor(
        protocolVersion: String,
        config: CloudBackendServerConfig,
        proxies: TrustedProxyAllowlist,
        database: PostgresDatabase,
        tokens: PostgresDeviceTokenStore,
        agentCli: AgentCliCredentialRegistry,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ) : this(
        protocolVersion, config, proxies, agentCli,
        { it.resolveOptionalSessionPrincipal(database, tokens, agentCli) },
        { id -> withContext(database.ioDispatcher) { tokens.verifyBrowserSession(id) != null } },
        { id -> withContext(database.ioDispatcher) { tokens.isTokenActive(id) } },
        isLiveHost,
    )

    override suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity {
        // Business endpoints require a single header even for reads. CLI has its own version gate.
        if (call.request.headers.getAll(BusinessProtocolHeader)?.singleOrNull() != protocolVersion) {
            rejectBusiness(BusinessErrorCode.UPGRADE_REQUIRED)
        }
        return when (val identity = authenticateCaller(call)) {
            is CallerIdentity.OperatorCookie -> CloudBusinessIdentity(BusinessCaller.OperatorCookie, identity.credential)
            is CallerIdentity.OperatorBearer -> CloudBusinessIdentity(BusinessCaller.OperatorBearer, identity.credential)
            is CallerIdentity.AgentCli -> CloudBusinessIdentity(BusinessCaller.AgentCli, identity.credential, identity.host)
            CallerIdentity.EnvironmentAgent -> CloudBusinessIdentity(BusinessCaller.EnvironmentAgent)
        }
    }

    /** For POST /cli: a scope-bearing AgentCli identity can never be mistaken for an operator. */
    suspend fun authenticateCli(call: RoutingCall): CallerIdentity.Cli =
        when (val identity = authenticateCaller(call)) {
            is CallerIdentity.Cli -> identity
            is CallerIdentity.OperatorCookie, CallerIdentity.EnvironmentAgent -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }

    suspend fun authenticateCaller(call: RoutingCall): CallerIdentity {
        // This is also the identity reader used by the existing auth facade. It does not fall back
        // when any Authorization header was present, including duplicate/malformed values.
        val principal = resolvePrincipal(call)
            ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        val sessionId = principal.sessionId
        val cli = principal.agentCliCredential
        val tokenId = principal.tokenId
        return when {
            sessionId != null -> {
                requireCookieOrigin(call)
                CallerIdentity.OperatorCookie(
                    BusinessCredential(
                        BusinessCredentialKey.Browser(sha256Hex(sessionId)), tokenId, principal.expiresAt,
                    ) { isBrowserActive(sessionId) },
                )
            }
            cli != null -> {
                if (!agentCli.isAuthorized(cli, isLiveHost)) {
                    rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                }
                CallerIdentity.AgentCli(
                    cli.hostKey,
                    BusinessCredential(BusinessCredentialKey.AgentCli(cli.credentialId), null, cli.expiresAt) {
                        agentCli.isAuthorized(cli, isLiveHost)
                    },
                )
            }
            principal.role == TokenRole.FrontendClient && tokenId != null -> CallerIdentity.OperatorBearer(
                BusinessCredential(BusinessCredentialKey.Device(tokenId), tokenId, principal.expiresAt) {
                    isTokenActive(tokenId)
                },
            )
            principal.role == TokenRole.EnvironmentAgent -> CallerIdentity.EnvironmentAgent
            // A durable AgentCli row alone cannot establish a live execution host.
            else -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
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
            sameOrigin && headers.getAll(BusinessCsrfHeader)?.singleOrNull() == protocolVersion
        } else {
            if (supplied != null) sameOrigin
            else headers.getAll("Sec-Fetch-Site")?.singleOrNull() == "same-origin"
        }
        if (!allowed) rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
}

internal class CloudBusinessIdentity(
    val caller: BusinessCaller,
    val credential: BusinessCredential? = null,
    val host: AgentCliHostKey? = null,
) {
    suspend fun recheckProcessCredential() {
        if (caller == BusinessCaller.AgentCli && credential?.verify?.invoke() != true) {
            rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
    }
}

internal sealed interface BusinessCredentialKey {
    data class Browser(val sessionHash: String) : BusinessCredentialKey
    data class Device(val tokenId: String) : BusinessCredentialKey
    data class AgentCli(val credentialId: String) : BusinessCredentialKey
}

internal class BusinessCredential(
    val key: BusinessCredentialKey,
    val parentDeviceId: String?,
    val expiresAt: Instant?,
    val verify: suspend () -> Boolean,
)
