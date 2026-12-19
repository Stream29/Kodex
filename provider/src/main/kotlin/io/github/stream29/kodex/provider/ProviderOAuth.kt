package io.github.stream29.kodex.provider

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.backend.http.rejectBusiness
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

/** Only the host knows which attempts are live. No attempt or timer belongs to this JVM. */
public interface OAuthAttemptStore {
    public fun ensureAdmission()
    public suspend fun start(target: OAuthTarget): OAuthAttemptStarted
    public suspend fun read(ref: AttemptRef, expectedTarget: OAuthTarget? = null): OAuthAttemptState
    public fun observe(ref: AttemptRef): Flow<OAuthAttemptState>
    public suspend fun cancel(ref: AttemptRef, pendingOnly: Boolean = false)
    public suspend fun isBusy(target: OAuthTarget): Boolean
    public suspend fun cancelTarget(target: OAuthTarget)
}

public class ProviderOAuth(
    private val providers: ProviderManager,
    private val openAi: OpenAiLoginClient,
) {
    private val logger = KotlinLogging.logger {}
    @Volatile public var attempts: OAuthAttemptStore? = null
    private val store: OAuthAttemptStore get() = checkNotNull(attempts) { "OAuth attempt store is not connected." }

    public suspend fun startAttempt(target: OAuthTarget): OAuthAttemptStarted {
        val active = store
        active.ensureAdmission()
        if (active.isBusy(target)) rejectBusiness(BusinessErrorCode.OAUTH_BUSY)
        return active.start(target)
    }

    public suspend fun readAttempt(ref: AttemptRef, expectedTarget: OAuthTarget? = null): OAuthAttemptState =
        store.read(ref, expectedTarget)

    public fun observeAttempt(ref: AttemptRef): Flow<OAuthAttemptState> = store.observe(ref)
    public suspend fun cancelAttempt(ref: AttemptRef): Unit = store.cancel(ref, pendingOnly = false)
    public suspend fun releasePending(ref: AttemptRef): Unit = store.cancel(ref, pendingOnly = true)

    public suspend fun prepareOpenAiDeviceCode(target: OAuthTarget.OpenAi): OpenAiDeviceCodeChallenge {
        providers.validateLoginTarget(target.target)
        return when (val result = openAi.requestDeviceCode()) {
            is OpenAiResult.Success -> result.value
            is OpenAiResult.Failure -> throw result.error.diagnostic("OpenAI device code request rejected")
        }
    }

    public suspend fun pollOpenAiDeviceCode(challenge: OpenAiDeviceCodeChallenge): OpenAiLoginResult<OpenAiDeviceCodePoll> =
        openAi.pollDeviceCodeAuthorization(challenge)

    public suspend fun completeOpenAiDeviceCode(
        target: OAuthTarget.OpenAi,
        challenge: OpenAiDeviceCodeChallenge,
        authorization: OpenAiDeviceCodeAuthorization,
    ) {
        val request = OpenAiAuthorizationCodeExchange(
            authorization.authorizationCode, challenge.callbackRedirectUri, authorization.codeVerifier,
        )
        when (val result = openAi.exchangeAuthorizationCode(request)) {
            is OpenAiResult.Success -> providers.commitOAuthLogin(target.target, result.value)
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

    public suspend fun removeAuthentication(credentialId: String) {
        if (credentialId.isNotBlank()) {
            attempts?.cancelTarget(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(credentialId)))
        }
        providers.delete(credentialId)
    }

}
