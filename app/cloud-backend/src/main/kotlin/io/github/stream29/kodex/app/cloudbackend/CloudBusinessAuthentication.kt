package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.contract.http.BusinessCaller
import io.github.stream29.kodex.rpc.server.RpcCallerIdentity
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingCall
import kotlinx.coroutines.withContext
import kotlin.time.Instant

internal const val BusinessCsrfHeader = "X-Kodex-Protocol"

/** A Cloud upstream request is never classified by a desktop page's loopback cookie. */
internal class CloudBusinessAuthentication(
    private val config: CloudBackendServerConfig,
    private val proxies: TrustedProxyAllowlist,
    private val agentCli: AgentCliCredentialRegistry,
    private val resolvePrincipal: suspend (RoutingCall) -> AuthenticatedPrincipal?,
    private val isBrowserActive: suspend (String) -> Boolean,
    private val isTokenActive: suspend (String) -> Boolean,
    private val isLiveHost: suspend (AgentCliHostKey) -> Boolean,
) : BusinessAuthenticator {
    constructor(
        config: CloudBackendServerConfig,
        proxies: TrustedProxyAllowlist,
        database: PostgresDatabase,
        tokens: PostgresDeviceTokenStore,
        agentCli: AgentCliCredentialRegistry,
        isLiveHost: suspend (AgentCliHostKey) -> Boolean,
    ) : this(
        config, proxies, agentCli,
        { it.resolveOptionalSessionPrincipal(database, tokens, agentCli) },
        { id -> withContext(database.ioDispatcher) { tokens.verifyBrowserSession(id) != null } },
        { id -> withContext(database.ioDispatcher) { tokens.isTokenActive(id) } },
        isLiveHost,
    )

    override suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity {
        // This is also the identity reader used by the existing auth facade. It does not fall back
        // when any Authorization header was present, including duplicate/malformed values.
        val principal = resolvePrincipal(call)
            ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        val sessionId = principal.sessionId
        val cli = principal.agentCliCredential
        val acpCli = principal.acpCliCredential
        val tokenId = principal.tokenId
        return when {
            sessionId != null -> {
                requireCookieOrigin(call)
                CloudBusinessIdentity(
                    BusinessCaller.OperatorCookie,
                    BusinessCredential(
                        BusinessCredentialKey.Browser(sha256Hex(sessionId)), tokenId, principal.expiresAt,
                    ) { isBrowserActive(sessionId) },
                )
            }
            cli != null -> {
                if (!isLiveHost(cli.hostKey) || !agentCli.isActive(cli.credentialId)) {
                    rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                }
                CloudBusinessIdentity(
                    BusinessCaller.AgentCli,
                    BusinessCredential(BusinessCredentialKey.AgentCli(cli.credentialId), null, cli.expiresAt) {
                        agentCli.isActive(cli.credentialId) && isLiveHost(cli.hostKey)
                    },
                    cli.hostKey,
                )
            }
            acpCli != null -> {
                val registry = checkNotNull(call.acpCliRegistry)
                if (!registry.isActive(acpCli)) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                CloudBusinessIdentity(
                    BusinessCaller.AcpCli,
                    BusinessCredential(BusinessCredentialKey.AcpCli(acpCli.credentialId), null, acpCli.expiresAt) {
                        registry.isActive(acpCli)
                    },
                    acpHost = acpCli.hostKey,
                )
            }
            principal.role == TokenRole.FrontendClient && tokenId != null -> CloudBusinessIdentity(
                BusinessCaller.OperatorBearer,
                BusinessCredential(BusinessCredentialKey.Device(tokenId), tokenId, principal.expiresAt) {
                    isTokenActive(tokenId)
                },
            )
            principal.role == TokenRole.EnvironmentAgent -> CloudBusinessIdentity(BusinessCaller.EnvironmentAgent)
            // Durable legacy AgentCli rows are not proof of a current in-memory execution host.
            else -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        }
    }

    private fun requireCookieOrigin(call: RoutingCall) {
        val headers = call.request.headers
        if (headers.getAll(HttpHeaders.Host)?.let { it.singleOrNull()?.let(::isValidAuthority) != true } == true) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val authority = call.businessHttp2Head()?.authority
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
        val allowed = if (call.request.httpMethod == HttpMethod.Post) {
            sameOrigin && headers.getAll(BusinessCsrfHeader)?.singleOrNull() == BackendBusinessProtocol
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
    val acpHost: AcpCliHostKey? = null,
) {
    val acpSessionId: AcpSessionId? get() = acpHost?.sessionId
    val boundEnvironmentId: EnvironmentId? get() = host?.environmentId ?: acpHost?.environmentId

    fun rpcCaller(): RpcCallerIdentity = when (caller) {
        BusinessCaller.OperatorBearer -> RpcCallerIdentity.Operator(allowAgentSql = true)
        BusinessCaller.OperatorCookie -> RpcCallerIdentity.Operator(allowAgentSql = false)
        BusinessCaller.AgentCli -> requireNotNull(host).let {
            RpcCallerIdentity.AgentCli(it.agentId, it.invocationId, it.environmentId.value)
        }
        BusinessCaller.AcpCli -> requireNotNull(acpHost).let {
            RpcCallerIdentity.AcpCli(it.sessionId, it.environmentId.value)
        }
        else -> error("No frontend service identity")
    }
}

internal sealed interface BusinessCredentialKey {
    data class Browser(val sessionHash: String) : BusinessCredentialKey
    data class Device(val tokenId: String) : BusinessCredentialKey
    data class AgentCli(val credentialId: String) : BusinessCredentialKey
    data class AcpCli(val credentialId: String) : BusinessCredentialKey
}

internal class BusinessCredential(
    val key: BusinessCredentialKey,
    val parentDeviceId: String?,
    val expiresAt: Instant?,
    val verify: suspend () -> Boolean,
)
