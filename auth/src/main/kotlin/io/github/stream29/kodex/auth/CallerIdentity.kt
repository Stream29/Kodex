package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import kotlin.time.Instant

public data class AuthenticatedPrincipal(
    public val tokenId: String?,
    public val label: String?,
    public val device: DeviceTokenRecord? = null,
    public val viaCookie: Boolean,
    public val sessionId: String? = null,
    public val agentCliCredential: ActiveAgentCliCredential? = null,
    public val expiresAt: Instant? = null,
)

public data class AgentPrincipal(public val record: DeviceTokenRecord)

/** The authenticated identity; only [Cli] variants may reach the server CLI. */
public sealed interface CallerIdentity {
    public sealed interface Cli : CallerIdentity {
        public val credential: BusinessCredential
    }

    public data class OperatorBearer(override val credential: BusinessCredential) : Cli
    public data class AgentCli(public val host: AgentCliHostKey, override val credential: BusinessCredential) : Cli
    public data class OperatorCookie(public val credential: BusinessCredential) : CallerIdentity
    public data object EnvironmentAgent : CallerIdentity
}

public sealed interface BusinessCredentialKey {
    public data class Browser(public val sessionHash: String) : BusinessCredentialKey
    public data class Device(public val tokenId: String) : BusinessCredentialKey
    public data class AgentCli(public val credentialId: String) : BusinessCredentialKey
}

public class BusinessCredential(
    public val key: BusinessCredentialKey,
    public val parentDeviceId: String?,
    public val expiresAt: Instant?,
    public val verify: suspend () -> Boolean,
)

public suspend fun resolvePrincipal(
    bearer: String?, authorizationPresent: Boolean, readCookie: () -> String?,
    agentCliRegistry: AgentCliCredentialRegistry,
    verifyDevice: suspend (String) -> DeviceTokenRecord?,
    verifyBrowser: suspend (String) -> VerifiedBrowserSession?,
): AuthenticatedPrincipal? {
    if (!bearer.isNullOrEmpty()) {
        if (agentCliRegistry.isCliToken(bearer)) {
            val activeCli = agentCliRegistry.verify(bearer) ?: return null
            return AuthenticatedPrincipal(
                tokenId = activeCli.credentialId,
                label = null,
                viaCookie = false,
                agentCliCredential = activeCli,
                expiresAt = activeCli.expiresAt,
            )
        }
        val record = verifyDevice(bearer)
        return record?.let {
            AuthenticatedPrincipal(
                device = it,
                tokenId = it.tokenId,
                label = it.label,
                viaCookie = false,
                expiresAt = it.expiresAt,
            )
        }
    }
    if (authorizationPresent) return null
    val sessionCookie = readCookie()
    if (!sessionCookie.isNullOrEmpty()) {
        val record = verifyBrowser(sessionCookie)
        return record?.let {
            AuthenticatedPrincipal(
                tokenId = it.token?.tokenId,
                label = it.token?.label,
                viaCookie = true,
                sessionId = sessionCookie,
                expiresAt = minOf(it.expiresAt, it.token?.expiresAt ?: it.expiresAt),
            )
        }
    }
    return null
}

public suspend fun classifyCaller(
    principal: AuthenticatedPrincipal, agentCli: AgentCliCredentialRegistry, isLiveHost: AgentCliHostLiveness,
    isBrowserActive: suspend (String) -> Boolean, isTokenActive: suspend (String) -> Boolean,
    requireCookieOrigin: () -> Unit,
): CallerIdentity {
    val sessionId = principal.sessionId
    val cli = principal.agentCliCredential
    val tokenId = principal.tokenId
    return when {
        sessionId != null -> {
            requireCookieOrigin()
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
        principal.device?.isFrontend == true && tokenId != null -> CallerIdentity.OperatorBearer(
            BusinessCredential(BusinessCredentialKey.Device(tokenId), tokenId, principal.expiresAt) {
                isTokenActive(tokenId)
            },
        )
        principal.device?.isEnvironmentAgent == true -> CallerIdentity.EnvironmentAgent
        // A durable AgentCli row alone cannot establish a live execution host.
        else -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
    }
}
