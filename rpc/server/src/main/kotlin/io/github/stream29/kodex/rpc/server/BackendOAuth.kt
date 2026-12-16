package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.impl.PreparedMcpOAuthLogin
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException

/** Only the host knows which attempts are live. No attempt or timer belongs to this JVM. */
public interface OAuthTargetControl {
    public suspend fun isBusy(target: OAuthTarget): Boolean
    public suspend fun cancelTarget(target: OAuthTarget)
}

public class BackendOAuth internal constructor(
    private val providers: BackendProviderStore,
    private val openAi: OpenAiLoginClient,
    private val mcp: McpManagerImpl,
    private val client: DefaultMcpOAuthClient,
) {
    @Volatile public var attempts: OAuthTargetControl? = null

    public suspend fun prepareMcp(target: OAuthTarget.Mcp, redirectUri: String): PreparedMcpOAuthLogin =
        mcp.prepareLogin(target.serverName, redirectUri)

    public suspend fun completeMcp(
        target: OAuthTarget.Mcp,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized {
        val initialized = client.exchangeAuthorizationCode(context, code)
        mcp.commitLogin(target.serverName, context, initialized)
        return initialized
    }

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
            BackendLogger.warn(credentialFailure("Syncing committed OpenAI login", failure)) {
                "Login committed; provider maintenance will retry the local cache update."
            }
        }
    }

    internal suspend fun removeAuthentication(credentialId: String) {
        if (credentialId.isNotBlank()) {
            attempts?.cancelTarget(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(credentialId)))
        }
        providers.deleteProvider(credentialId)
    }

    internal suspend fun logoutMcpServer(name: String) {
        if (attempts?.isBusy(OAuthTarget.Mcp(name)) == true) {
            throw IllegalArgumentException("MCP server '$name' is currently authorizing.", McpOperationRejected.oauthBusy())
        }
        mcp.logout(name)
    }
}
