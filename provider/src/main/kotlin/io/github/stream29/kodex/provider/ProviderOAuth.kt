package io.github.stream29.kodex.provider

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.provider.catalog.ProviderRejection
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** The only late-bound part of an interactive destination is an omitted new-provider label. */
public data class OAuthWriteBinding(
    public val caller: UserContext,
    public val owner: ResourceOwner,
    public val target: OAuthTarget,
) {
    public fun permits(actor: UserContext, destination: ResourceOwner, write: OAuthTarget): Boolean {
        if (actor.userId != caller.userId || actor.tenantId != caller.tenantId || destination != owner) return false
        if (!owner.canWriteBy(caller) || !owner.canWriteBy(actor)) return false
        val create = (target as? OAuthTarget.OpenAi)?.target as? OpenAiOAuthTarget.CreateNew ?: return target == write
        val resolved = (write as? OAuthTarget.OpenAi)?.target as? OpenAiOAuthTarget.CreateNew ?: return false
        return create.label == null || create.label?.trim() == resolved.label?.trim()
    }
}

/** Only the host knows which attempts are live. No attempt or timer belongs to this JVM. */
public interface OAuthAttemptStore {
    public fun ensureAdmission()
    public suspend fun start(caller: UserContext, owner: ResourceOwner, target: OAuthTarget): OAuthAttemptStarted
    public suspend fun read(
        caller: UserContext, owner: ResourceOwner, ref: AttemptRef, expectedTarget: OAuthTarget? = null,
    ): OAuthAttemptState
    public fun observe(caller: UserContext, owner: ResourceOwner, ref: AttemptRef): Flow<OAuthAttemptState>
    public suspend fun cancel(caller: UserContext, owner: ResourceOwner, ref: AttemptRef, pendingOnly: Boolean = false)
    public suspend fun isBusy(caller: UserContext, owner: ResourceOwner, target: OAuthTarget): Boolean
}

public class ProviderOAuth(
    private val providers: ProviderManager,
    private val openAi: OpenAiLoginClient,
) {
    private val logger = KotlinLogging.logger {}
    @Volatile public var attempts: OAuthAttemptStore? = null
    private val store: OAuthAttemptStore get() = checkNotNull(attempts) { "OAuth attempt store is not connected." }

    public suspend fun startAttempt(caller: UserContext, owner: ResourceOwner, target: OAuthTarget): OAuthAttemptStarted {
        owner.requireProviderWriter(caller)
        val active = store
        active.ensureAdmission()
        if (active.isBusy(caller, owner, target)) throw ProviderRejection(ProviderRejectionReason.OAUTH_BUSY)
        return active.start(caller, owner, target)
    }

    public suspend fun readAttempt(
        caller: UserContext, owner: ResourceOwner, ref: AttemptRef, expectedTarget: OAuthTarget? = null,
    ): OAuthAttemptState = store.read(caller, owner, ref, expectedTarget)

    public fun observeAttempt(caller: UserContext, owner: ResourceOwner, ref: AttemptRef): Flow<OAuthAttemptState> =
        store.observe(caller, owner, ref)
    public suspend fun cancelAttempt(caller: UserContext, owner: ResourceOwner, ref: AttemptRef): Unit =
        store.cancel(caller, owner, ref, pendingOnly = false)
    public suspend fun releasePending(caller: UserContext, owner: ResourceOwner, ref: AttemptRef): Unit =
        store.cancel(caller, owner, ref, pendingOnly = true)

    public suspend fun prepareOpenAiDeviceCode(
        caller: UserContext, owner: ResourceOwner, target: OAuthTarget.OpenAi,
    ): OpenAiDeviceCodeChallenge {
        providers.validateLoginTarget(caller, owner, target.target)
        return when (val result = openAi.requestDeviceCode()) {
            is OpenAiResult.Success -> result.value
            is OpenAiResult.Failure -> throw result.error.diagnostic("OpenAI device code request rejected")
        }
    }

    public suspend fun pollOpenAiDeviceCode(challenge: OpenAiDeviceCodeChallenge): OpenAiLoginResult<OpenAiDeviceCodePoll> =
        openAi.pollDeviceCodeAuthorization(challenge)

    public suspend fun completeOpenAiDeviceCode(
        caller: UserContext,
        owner: ResourceOwner,
        target: OAuthTarget.OpenAi,
        challenge: OpenAiDeviceCodeChallenge,
        authorization: OpenAiDeviceCodeAuthorization,
    ) {
        owner.requireProviderWriter(caller)
        val request = OpenAiAuthorizationCodeExchange(
            authorization.authorizationCode, challenge.callbackRedirectUri, authorization.codeVerifier,
        )
        when (val result = openAi.exchangeAuthorizationCode(request)) {
            is OpenAiResult.Success -> providers.commitOAuthLogin(caller, owner, target.target, result.value)
            is OpenAiResult.Failure -> throw result.error.diagnostic("OpenAI authorization code exchange rejected")
        }
    }

    public suspend fun syncCommittedOpenAiLogin() {
        try {
            providers.syncFromRepository()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(credentialFailure("Syncing committed OpenAI login", failure)) {
                "Login committed; provider maintenance will retry the local cache update."
            }
        }
    }

}
