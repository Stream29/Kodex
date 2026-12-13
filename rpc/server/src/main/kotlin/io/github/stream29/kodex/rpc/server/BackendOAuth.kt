package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.models.OAuthAuthorization
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Backend-private attempt registry. Handles are unique across target kinds;
 * completion/cancellation never resolve a target from current frontend state.
 */
internal class BackendOAuth internal constructor(
    scope: CoroutineScope,
    private val providers: BackendProviderStore,
    private val openAi: OpenAiLoginClient,
    private val mcp: McpManagerImpl,
    private val allowCustomRedirect: Boolean = false,
    private val waitForCallbackDeadline: suspend (Duration) -> Unit = { delay(it) },
) : AutoCloseable {
    private val owner = scope.supervisorChildScope()
    private val mutex = Mutex()
    private val attempts = mutableMapOf<Long, Attempt>()
    private var nextId = 1L

    suspend fun closeAndJoin() {
        close()
        owner.cancelAndJoin()
    }

    /**
     * Allocates synchronously under the existing attempt lock. The callback is invoked before
     * preparation starts so a backend-owned listener can release an attempt even if its waiter
     * is cancelled before the authorization URL is ready.
     */
    internal suspend fun begin(
        target: OAuthTarget,
        redirectUri: String,
        onAllocated: (Long) -> Unit,
    ): BackendOAuthPreparation {
        currentCoroutineContext().ensureActive()
        owner.ensureActive()
        val mcpTarget = target as? OAuthTarget.Mcp
            ?: throw IllegalArgumentException("OpenAI OAuth uses Device Code Flow.")
        validateRedirect(mcpTarget, redirectUri, allowCustomRedirect)
        val attempt = mutex.withLock {
            require(attempts.values.none { it.target == mcpTarget }) { "This target is already authorizing." }
            check(nextId < Long.MAX_VALUE) { "OAuth attempt identities are exhausted." }
            Attempt(nextId++, mcpTarget, redirectUri).also { entry ->
                attempts[entry.id] = entry
                onAllocated(entry.id)
                // Enter the try/finally before cancellation can observe this
                // entry; even cancellation during preparation releases its slot.
                entry.work = owner.async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        mcp.loginWithPreparedCallback(mcpTarget.serverName, redirectUri) { prepared ->
                            require(prepared.preparedConfiguration.client.redirectUri == redirectUri) {
                                "The callback address does not match the MCP configuration."
                            }
                            ready(entry, prepared.state, prepared.authorizationUrl)
                            entry.code.await()
                        }
                    } catch (failure: Throwable) {
                        entry.authorization.completeExceptionally(failure)
                        throw failure
                    } finally {
                        withContext(NonCancellable) {
                            mutex.withLock {
                                entry.expiry?.cancel()
                                if (attempts[entry.id] === entry) attempts.remove(entry.id)
                            }
                        }
                    }
                }
                entry.work.invokeOnCompletion { cause ->
                    if (cause != null) entry.authorization.completeExceptionally(cause)
                }
            }
        }
        return BackendOAuthPreparation(attempt.id, attempt.authorization)
    }

    internal suspend fun waitingState(id: Long): String = mutex.withLock {
        val attempt = attempts[id] ?: error("Unknown OAuth attempt.")
        check(attempt.phase == AttemptPhase.Waiting) { "OAuth attempt is not waiting." }
        requireNotNull(attempt.state)
    }

    internal suspend fun holdPendingDeadline(id: Long): Boolean = mutex.withLock {
        val attempt = attempts[id] ?: return@withLock false
        if (attempt.phase != AttemptPhase.Waiting) return@withLock false
        attempt.expiry?.cancel()
        attempt.expiry = null
        true
    }

    suspend fun complete(id: Long, callbackUrl: String): Unit = accepted {
        val work = mutex.withLock {
            val attempt = attempts[id] ?: error("Unknown or completed OAuth attempt.")
            check(attempt.phase == AttemptPhase.Waiting) { "This OAuth attempt is not waiting for a callback." }
            val result = parseCallback(attempt.redirectUri, requireNotNull(attempt.state), callbackUrl)
            attempt.phase = AttemptPhase.Accepted
            attempt.expiry?.cancel()
            if (result == null) {
                attempt.work.cancel()
                error("Browser authorization was not completed.")
            }
            attempt.code.complete(result)
            attempt.work
        }
        work.await()
    }

    suspend fun cancel(id: Long): Unit = accepted {
        mutex.withLock {
            attempts[id]?.also {
                it.phase = AttemptPhase.Released
                it.expiry?.cancel()
                it.work.cancel()
            }
        }
    }

    suspend fun abandonPending(id: Long): Unit = accepted {
        mutex.withLock {
            attempts[id]?.takeIf {
                it.phase == AttemptPhase.Preparing || it.phase == AttemptPhase.Waiting
            }?.also {
                // The same lock linearizes callback acceptance and pending-only release.
                it.phase = AttemptPhase.Released
                it.expiry?.cancel()
                it.work.cancel()
            }
        }
    }

    internal suspend fun prepareOpenAiDeviceCode(target: OAuthTarget.OpenAi): OpenAiDeviceCodeChallenge = accepted {
        providers.validateLoginTarget(target.target)
        when (val result = openAi.requestDeviceCode()) {
            is OpenAiResult.Success -> result.value
            is OpenAiResult.Failure -> throw result.error.diagnostic("OpenAI device code request rejected")
        }
    }

    internal suspend fun pollOpenAiDeviceCode(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> = accepted {
        openAi.pollDeviceCodeAuthorization(challenge)
    }

    internal suspend fun completeOpenAiDeviceCode(
        target: OAuthTarget.OpenAi,
        challenge: OpenAiDeviceCodeChallenge,
        authorization: OpenAiDeviceCodeAuthorization,
    ): Unit = accepted {
        when (
            val result = openAi.exchangeAuthorizationCode(
                OpenAiAuthorizationCodeExchange(
                    authorizationCode = authorization.authorizationCode,
                    redirectUri = challenge.callbackRedirectUri,
                    codeVerifier = authorization.codeVerifier,
                ),
            )
        ) {
            is OpenAiResult.Success -> providers.commitOAuthLogin(target.target, result.value)
            is OpenAiResult.Failure -> throw result.error.diagnostic("OpenAI authorization code exchange rejected")
        }
    }

    suspend fun removeAuthentication(credentialId: String): Unit = accepted {
        if (credentialId.isNotBlank()) {
            mutex.withLock {
                attempts.values.filter {
                    it.target == OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(credentialId))
                }.forEach {
                    it.phase = AttemptPhase.Released
                    it.expiry?.cancel()
                    it.work.cancel()
                }
            }
        }
        providers.deleteProvider(credentialId)
    }

    suspend fun logoutMcpServer(name: String): Unit = accepted {
        mutex.withLock {
            if (attempts.values.any { it.target == OAuthTarget.Mcp(name) }) {
                throw IllegalArgumentException(
                    "MCP server '$name' is currently authorizing.",
                    McpOperationRejected.oauthBusy(),
                )
            }
        }
        mcp.logout(name)
    }

    private suspend fun ready(
        attempt: Attempt,
        state: String,
        url: String,
    ) {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            check(attempts[attempt.id] === attempt)
            check(attempt.phase == AttemptPhase.Preparing)
            attempt.state = state
            attempt.phase = AttemptPhase.Waiting
            attempt.expiry = owner.launch {
                waitForCallbackDeadline(10.minutes)
                mutex.withLock {
                    if (attempts[attempt.id] === attempt && attempt.phase == AttemptPhase.Waiting) {
                        attempt.phase = AttemptPhase.Released
                        attempt.work.cancel()
                    }
                }
            }
            attempt.authorization.complete(OAuthAuthorization(attempt.id, OAuthChallenge.BrowserRedirect(url)))
        }
    }

    private suspend fun <R> accepted(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        owner.ensureActive()
        val work = owner.async { block() }
        return try {
            work.await()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                work.cancel(cancelled)
                work.join()
            }
            throw cancelled
        }
    }

    override fun close() { owner.cancel() }
}

internal class BackendOAuthPreparation(
    val id: Long,
    val authorization: Deferred<OAuthAuthorization>,
)

private enum class AttemptPhase { Preparing, Waiting, Accepted, Released }

private class Attempt(val id: Long, val target: OAuthTarget, val redirectUri: String) {
    val authorization = CompletableDeferred<OAuthAuthorization>()
    val code = CompletableDeferred<String>()
    lateinit var work: Deferred<Unit>
    var phase = AttemptPhase.Preparing
    var state: String? = null
    var expiry: Job? = null
}

private fun validateRedirect(target: OAuthTarget, value: String, allowCustomRedirect: Boolean) {
    val uri = Url(value)
    val isLoopbackHttp = uri.protocol.name == "http" && uri.host in setOf("localhost", "127.0.0.1")
    val isCustomHttps = allowCustomRedirect && uri.protocol.name == "https" && uri.host.isNotBlank()
    require(isLoopbackHttp || isCustomHttps) {
        "OAuth requires a supported loopback redirect."
    }
    require(uri.user == null && uri.password == null && uri.fragment.isEmpty() && uri.parameters.isEmpty()) {
        "The redirect must not contain user information, query parameters or a fragment."
    }
    require(uri.port in 1..65535) { "The redirect port is invalid." }
    if (target is OAuthTarget.OpenAi && !isCustomHttps) {
        require(uri.host == "localhost" && uri.port in setOf(1455, 1457) && uri.encodedPath == "/auth/callback") {
            "The OpenAI callback address is unsupported."
        }
    }
}

/** Parses data only. Neither an arbitrary callback URL nor its redirect is fetched. */
private fun parseCallback(redirect: String, expectedState: String, callback: String): String? {
    val bound = Url(redirect)
    val result = Url(callback)
    require(result.protocol == bound.protocol && result.host == bound.host && result.port == bound.port &&
        result.encodedPath == bound.encodedPath && result.user == null && result.password == null &&
        result.fragment.isEmpty()) { "The callback address does not match this attempt." }
    val parameters = result.parameters
    require(parameters.getAll("state") == listOf(expectedState)) { "The OAuth state does not match this attempt." }
    val code = parameters.getAll("code")
    val error = parameters.getAll("error")
    require((code == null) != (error == null)) { "The OAuth response must contain one code or error." }
    if (error != null) {
        require(error.size == 1 && error.single().isNotBlank()) { "The OAuth error response is malformed." }
        return null
    }
    require(code?.size == 1 && code.single().isNotBlank()) { "The OAuth code response is malformed." }
    return code.single()
}
