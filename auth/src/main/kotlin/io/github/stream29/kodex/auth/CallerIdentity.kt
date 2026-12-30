package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import kotlin.time.Instant

public class AuthenticatedPrincipal internal constructor(
    public val user: UserContext?,
    public val environment: CallerIdentity.EnvironmentAgent? = null,
    public val tokenId: String?,
    public val label: String?,
    public val device: DeviceTokenRecord? = null,
    public val viaCookie: Boolean,
    public val sessionId: String? = null,
    public val agentCliCredential: ActiveAgentCliCredential? = null,
    public val expiresAt: Instant? = null,
) {
    init {
        require((user == null) != (environment == null))
        require(viaCookie == (sessionId != null))
        require(agentCliCredential == null || agentCliCredential.user == user)
    }
}

public class AgentPrincipal(verified: VerifiedDeviceToken.Environment) {
    public val record: DeviceTokenRecord = verified.record
}

/** The authenticated identity; only [Cli] variants may reach the server CLI. */
public sealed interface CallerIdentity {
    public sealed interface Business : CallerIdentity {
        public val user: UserContext
        public val credential: BusinessCredential
    }
    public sealed interface Cli : Business

    public data class OperatorBearer(override val user: UserContext, override val credential: BusinessCredential) : Cli
    public data class AgentCli(
        override val user: UserContext, public val host: AgentCliHostKey, override val credential: BusinessCredential,
    ) : Cli
    public data class OperatorCookie(override val user: UserContext, override val credential: BusinessCredential) : Business
    public data class EnvironmentAgent(public val environmentId: EnvironmentId, public val owner: ResourceOwner) : CallerIdentity {
        init { require(owner != ResourceOwner.Platform) }
    }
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
    private val recheck: suspend (Boolean) -> Boolean,
) {
    public suspend fun verify(afterOwnershipTransfer: Boolean = false): Boolean = recheck(afterOwnershipTransfer)
}

public suspend fun resolvePrincipal(
    bearer: String?, authorizationPresent: Boolean, readCookie: () -> String?,
    agentCliRegistry: AgentCliCredentialRegistry,
    verifyDevice: suspend (String) -> VerifiedDeviceToken?,
    verifyBrowser: suspend (String) -> VerifiedBrowserSession?,
): AuthenticatedPrincipal? {
    if (!bearer.isNullOrEmpty()) {
        if (agentCliRegistry.isCliToken(bearer)) {
            val activeCli = agentCliRegistry.verify(bearer) ?: return null
            return AuthenticatedPrincipal(
                user = activeCli.user,
                tokenId = activeCli.credentialId,
                label = null,
                viaCookie = false,
                agentCliCredential = activeCli,
                expiresAt = activeCli.expiresAt,
            )
        }
        val verified = verifyDevice(bearer) ?: return null
        return verified.record.let {
            AuthenticatedPrincipal(
                user = (verified as? VerifiedDeviceToken.Personal)?.user,
                environment = (verified as? VerifiedDeviceToken.Environment)?.let { env ->
                    CallerIdentity.EnvironmentAgent(checkNotNull(env.record.boundEnvironmentId), env.owner)
                },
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
                user = it.user,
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
    browserUser: suspend (String) -> UserContext?, tokenUser: suspend (String) -> UserContext?,
    requireCookieOrigin: () -> Unit,
): CallerIdentity {
    principal.environment?.let { return it }
    val user = principal.user ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
    val sessionId = principal.sessionId
    val cli = principal.agentCliCredential
    val tokenId = principal.tokenId
    fun matches(current: UserContext?, afterOwnershipTransfer: Boolean): Boolean =
        current == user || (
            current != null &&
                afterOwnershipTransfer &&
                user.role == TenantRole.Owner &&
                current == user.copy(role = TenantRole.Admin)
            )
    return when {
        sessionId != null -> {
            requireCookieOrigin()
            CallerIdentity.OperatorCookie(
                user,
                BusinessCredential(
                    BusinessCredentialKey.Browser(sha256Hex(sessionId)), tokenId, principal.expiresAt,
                ) { afterOwnershipTransfer -> matches(browserUser(sessionId), afterOwnershipTransfer) },
            )
        }
        cli != null -> {
            if (!agentCli.isAuthorized(cli, isLiveHost)) {
                throw AuthRejected(AuthReason.UNAUTHENTICATED)
            }
            CallerIdentity.AgentCli(
                user,
                cli.hostKey,
                BusinessCredential(BusinessCredentialKey.AgentCli(cli.credentialId), null, cli.expiresAt) { _ ->
                    agentCli.isAuthorized(cli, isLiveHost)
                },
            )
        }
        principal.device?.isFrontend == true && tokenId != null -> CallerIdentity.OperatorBearer(
            user,
            BusinessCredential(BusinessCredentialKey.Device(tokenId), tokenId, principal.expiresAt) { afterOwnershipTransfer ->
                matches(tokenUser(tokenId), afterOwnershipTransfer)
            },
        )
        // A durable AgentCli row alone cannot establish a live execution host.
        else -> throw AuthRejected(AuthReason.UNAUTHENTICATED)
    }
}
