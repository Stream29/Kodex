package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.OAuthLoopbackListener
import io.github.stream29.kodex.rpc.server.credentialFailure
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val CloudMcpOAuthCallbackPath: String = "/oauth/mcp/callback"

/**
 * Internal callback target key for [CloudOAuthCallbackHub], decoupled from any external
 * reverse-proxy path prefix so `--public-base-url https://host/prefix` matches internal
 * `/oauth/mcp/callback` route dispatch while preserving the exact external `redirect_uri`.
 */
public enum class CloudOAuthCallbackTarget {
    Mcp,
}

/**
 * Coordinates cloud HTTPS OAuth callbacks (`/oauth/mcp/callback`)
 * through the [OAuthLoopbackListener] contract with atomic single-use state admission.
 * OpenAI OAuth uses Device Code Flow and does not allocate HTTP callback listeners.
 */
public class CloudOAuthCallbackHub() {
    private val registryMutex = Mutex()
    private val armedByKey = mutableMapOf<Pair<CloudOAuthCallbackTarget, String>, HubOAuthListener>()

    public fun candidateRedirectUris(publicBaseUrl: String, target: OAuthTarget): List<String> {
        val base = publicBaseUrl.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://")) {
            "Cloud OAuth public base URL must use http:// or https://."
        }
        return when (target) {
            is OAuthTarget.Mcp -> listOf("$base$CloudMcpOAuthCallbackPath")
            is OAuthTarget.OpenAi -> emptyList()
        }
    }

    public fun openListener(
        scope: CoroutineScope,
        target: OAuthTarget,
        candidates: List<String>,
    ): OAuthLoopbackListener {
        val parentJob = requireNotNull(scope.coroutineContext[Job]) {
            "Cloud OAuth callback listener scope requires a Job."
        }
        val redirectUri = candidates.firstOrNull { it.isNotBlank() }
            ?: throw IllegalArgumentException("At least one cloud OAuth redirect URI candidate is required.")
        val parsed = try {
            Url(redirectUri)
        } catch (failure: Exception) {
            val diagnostic = credentialFailure("Parsing cloud OAuth redirect URI", failure)
            throw IllegalArgumentException(diagnostic.message, diagnostic)
        }
        require(parsed.protocol.name in setOf("https", "http") && parsed.host.isNotBlank()) {
            "Cloud OAuth redirect URI must use http:// or https:// with a non-blank host."
        }
        require(parsed.user == null && parsed.password == null && parsed.parameters.isEmpty() && parsed.fragment.isEmpty()) {
            "Cloud OAuth redirect URI must not include credentials, query parameters, or fragments."
        }
        val callbackTarget = when (target) {
            is OAuthTarget.Mcp -> CloudOAuthCallbackTarget.Mcp
            is OAuthTarget.OpenAi -> throw IllegalArgumentException(
                "OpenAI OAuth uses Device Code Flow and does not open a callback listener.",
            )
        }
        return HubOAuthListener(
            hub = this,
            parentJob = parentJob,
            callbackTarget = callbackTarget,
            redirectUri = redirectUri,
        )
    }

    internal suspend fun register(target: CloudOAuthCallbackTarget, state: String, listener: HubOAuthListener) {
        registryMutex.withLock {
            val key = target to state
            check(key !in armedByKey) { "An OAuth callback listener is already armed for this state." }
            armedByKey[key] = listener
        }
    }

    internal suspend fun unregister(target: CloudOAuthCallbackTarget, state: String?, listener: HubOAuthListener) {
        if (state == null) return
        registryMutex.withLock {
            val key = target to state
            if (armedByKey[key] === listener) {
                armedByKey.remove(key)
            }
        }
    }

    public suspend fun handleCallback(
        path: String,
        query: Map<String, List<String>>,
        rawQuery: String,
    ): Boolean {
        val target = when {
            path == CloudMcpOAuthCallbackPath || path.endsWith(CloudMcpOAuthCallbackPath) -> CloudOAuthCallbackTarget.Mcp
            else -> return false
        }
        return handleCallback(target = target, query = query, rawQuery = rawQuery)
    }

    public suspend fun handleCallback(
        target: CloudOAuthCallbackTarget,
        query: Map<String, List<String>>,
        rawQuery: String,
    ): Boolean {
        val stateValues = query["state"] ?: return false
        if (stateValues.size != 1) return false
        val state = stateValues.single()
        if (state.isBlank()) return false

        val codeValues = query["code"].orEmpty()
        val errorValues = query["error"].orEmpty()
        if (codeValues.size > 1 || errorValues.size > 1) return false
        val hasCode = codeValues.size == 1
        val hasError = errorValues.size == 1
        if (hasCode == hasError) return false
        val primaryValue = if (hasCode) codeValues.single() else errorValues.single()
        if (primaryValue.isBlank()) return false

        val listener = registryMutex.withLock {
            armedByKey[target to state]
        } ?: return false

        return listener.tryAccept(state = state, rawQuery = rawQuery)
    }
}

internal class HubOAuthListener(
    private val hub: CloudOAuthCallbackHub,
    private val parentJob: Job,
    private val callbackTarget: CloudOAuthCallbackTarget,
    override val redirectUri: String,
) : OAuthLoopbackListener {
    private val gate = Mutex()
    private val callback = CompletableDeferred<String>()
    private val waitClaimed = CompletableDeferred<Unit>()
    private var armedState: String? = null
    private var admit: suspend () -> Boolean = { true }
    private var claimed: Boolean = false
    private var closing: Boolean = false

    override suspend fun armStateWithAdmission(
        state: String,
        admit: suspend () -> Boolean,
    ) {
        require(state.isNotBlank()) { "OAuth state must not be blank." }
        var previousState: String? = null
        gate.withLock {
            currentCoroutineContext().ensureActive()
            check(parentJob.isActive && !closing && !claimed && !callback.isCompleted) {
                "Cloud OAuth callback listener is no longer available."
            }
            previousState = armedState
            this.armedState = state
            this.admit = admit
        }
        if (previousState != null && previousState != state) {
            hub.unregister(callbackTarget, previousState, this)
        }
        try {
            hub.register(callbackTarget, state, this)
        } catch (failure: Throwable) {
            gate.withLock {
                if (armedState == state) armedState = null
            }
            throw failure
        }
    }

    internal suspend fun tryAccept(state: String, rawQuery: String): Boolean {
        val accepted = gate.withLock {
            if (!parentJob.isActive || closing || claimed || callback.isCompleted) return@withLock false
            if (armedState != state) return@withLock false
            if (!admit()) return@withLock false
            claimed = true
            callback.complete("$redirectUri?$rawQuery")
            true
        }
        if (accepted) {
            hub.unregister(callbackTarget, state, this)
        }
        return accepted
    }

    override suspend fun awaitCallback(): String {
        check(waitClaimed.complete(Unit)) { "Cloud OAuth callback wait already claimed." }
        return try {
            callback.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw credentialFailure("Awaiting cloud OAuth callback", failure)
        }
    }

    override suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            val stateToUnregister = gate.withLock {
                closing = true
                val s = armedState
                armedState = null
                s
            }
            hub.unregister(callbackTarget, stateToUnregister, this@HubOAuthListener)
            callback.cancel(CancellationException("Cloud OAuth callback listener closed."))
        }
    }
}
